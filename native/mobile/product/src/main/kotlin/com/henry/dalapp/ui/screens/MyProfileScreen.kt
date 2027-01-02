package com.henry.dalapp.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MyProfileScreen(
    resident: AndroidResident,
    appearance: PhoneAppearance?,
    onBack: () -> Unit,
) {
    var retry by remember { mutableIntStateOf(0) }
    var profile by remember { mutableStateOf<WireOwnerProfile?>(null) }
    var failed by remember { mutableStateOf(false) }
    var conflict by remember { mutableStateOf(false) }
    var reading by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(resident, retry) {
        failed = false
        try { profile = resident.ownerProfile() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val saved = profile
    if (reading && saved != null) {
        DocumentPage(
            title = stringResource(R.string.profile_my_context), text = saved.body,
            onBack = { reading = false; retry++ },
            subtitle = stringResource(R.string.profile_my_scope),
            failure = stringResource(if (conflict) R.string.profile_conflict else R.string.profile_save_failed),
            onSave = { _, draft ->
                try {
                    profile = resident.saveProfile(saved, draft)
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
    SubPageScaffold(title = stringResource(R.string.profile_my_title), onBack = onBack) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
            .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
            if (appearance != null) MyAvatarEditor(resident, appearance)
            ProfileRows {
                ProfileRow(stringResource(R.string.profile_my_context), summary(saved?.body, failed),
                    enabled = saved != null && !failed) { reading = true }
            }
            if (failed) TextButton(onClick = { retry++ }) { Text(stringResource(R.string.memory_retry)) }
        }
    }
}

@Composable
private fun MyAvatarEditor(resident: AndroidResident, look: PhoneAppearance) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun update(action: suspend () -> Unit) {
        saving = true
        failed = false
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { saving = false }
        }
    }
    ChatProfileHeader(
        "self", look.nickname.ifBlank { stringResource(R.string.home_me) },
        { update { resident.avatar(context, "self", it, look.avatarEdge) } },
        onNicknameChange = { update { resident.nickname(it) } },
        enabled = !saving, nickname = look.nickname, nicknameError = { draft ->
            val value = draft.trim()
            if (value.codePointCount(0, value.length) > look.limit || value.any(Char::isISOControl))
                stringResource(R.string.home_nickname_format, look.limit) else null
        },
    )
    Text(stringResource(R.string.home_local_look), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (failed) Text(stringResource(R.string.profile_appearance_failed), color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun summary(value: String?, failed: Boolean) = when {
    failed -> stringResource(R.string.profile_read_failed)
    value == null -> stringResource(R.string.profile_loading)
    value.isBlank() -> stringResource(R.string.profile_not_set)
    else -> value.lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")
}

@Composable
internal fun ProfileRows(content: @Composable () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) { Column { content() } }
}

@Composable
internal fun ProfileRow(title: String, detail: String, enabled: Boolean = true, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(detail, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingContent = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    )
}
