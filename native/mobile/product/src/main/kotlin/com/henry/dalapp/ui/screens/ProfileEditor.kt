package com.henry.dalapp.ui.screens

import com.henry.dalapp.contract.resident.*

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.designsystem.R as Design
import com.henry.dalapp.feature.chat.chatIssue
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

@Composable
internal fun NewFriend(models: AssistantModels, back: () -> Unit, saved: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    var issue by remember { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    SubPageScaffold(stringResource(R.string.home_new_friend), back) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding()
            .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ChatAvatar(name, name, Modifier.size(64.dp).align(Alignment.CenterHorizontally))
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                enabled = !saving, label = { Text(stringResource(R.string.resident_name)) })
            Button({
                saving = true
                scope.launch {
                    try { saved(models.create(name)) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { issue = e.chatIssue() }
                    finally { saving = false }
                }
            }, Modifier.fillMaxWidth(), enabled = !saving && name.isNotBlank()) {
                Text(stringResource(R.string.resident_add))
            }
            issue?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        }
    }
}

private enum class ProfileField(
    val title: Int,
    val hint: Int,
    val text: (WireProfile) -> String,
    val edit: (WireProfile, String) -> WireProfile,
) {
    Name(Design.string.persona_name, R.string.profile_persona_scope, WireProfile::name, { p, v -> p.copy(name = v) }),
    Gender(Design.string.persona_gender, R.string.friend_gender_hint, WireProfile::gender, { p, v -> p.copy(gender = v) }),
    Appearance(Design.string.persona_appearance, R.string.friend_appearance_hint, WireProfile::appearance, { p, v -> p.copy(appearance = v) }),
    Identity(Design.string.persona_identity, R.string.profile_persona_identity_hint, WireProfile::persona, { p, v -> p.copy(persona = v) }),
    Soul(Design.string.persona_soul, R.string.profile_persona_soul_hint, WireProfile::style, { p, v -> p.copy(style = v) }),
}

@Composable
internal fun ProfileEditor(resident: AndroidResident, owner: String, back: () -> Unit, speech: () -> Unit, settings: () -> Unit) {
    var current by remember { mutableStateOf<WireProfile?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var conflict by remember { mutableStateOf(false) }
    var field by rememberSaveable { mutableStateOf<ProfileField?>(null) }
    var voice by rememberSaveable(owner) { mutableStateOf(false) }
    LaunchedEffect(owner, retry) {
        failed = false
        try { current = resident.read { WireProfile.read(command(Command.Profile(recipient(owner)))) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val saved = current
    val open = field
    if (saved != null && voice) {
        FriendVoice(resident, owner, saved, speech, { voice = false; retry++ }) { current = it; voice = false }
        return
    }
    if (saved != null && open != null) {
        DocumentPage(
            title = stringResource(open.title), text = open.text(saved),
            onBack = { field = null; retry++ },
            failure = stringResource(if (conflict) R.string.profile_conflict else R.string.profile_save_failed),
            subtitle = stringResource(open.hint),
            header = { editing, _ ->
                if (open == ProfileField.Appearance && !editing) {
                    FriendPortraits(resident, owner, saved, settings) { current = it }
                }
            },
            canSave = { open != ProfileField.Name || it.isNotBlank() },
            onSave = { _, draft ->
                try {
                    val next = open.edit(saved, draft)
                    val revision = resident.change {
                        command(Command.SetProfile(recipient(owner), next)).jsonPrimitive.long
                    }
                    current = next.copy(revision = revision)
                    true
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    conflict = (e as? HomeFailure)?.code == "stale"
                    false
                }
            },
        )
        return
    }
    SubPageScaffold(stringResource(R.string.profile_persona_heading), back) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
            .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
            Text(stringResource(R.string.profile_persona_scope), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            ProfileRows {
                for (item in ProfileField.entries) {
                    ProfileRow(stringResource(item.title), summary(saved?.let(item.text), failed),
                        enabled = saved != null && !failed) { field = item }
                    if (item == ProfileField.Gender) ProfileRow(
                        stringResource(R.string.friend_voice),
                        if (saved != null) voiceLabel(saved.voice) else summary(null, failed),
                        enabled = saved != null && !failed,
                    ) { voice = true }
                }
            }
            FriendMedia(resident, owner)
            if (failed) TextButton(onClick = { retry++ }) { Text(stringResource(R.string.memory_retry)) }
        }
    }
}
