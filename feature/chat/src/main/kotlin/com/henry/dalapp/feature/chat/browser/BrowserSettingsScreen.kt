package com.henry.dalapp.feature.chat.browser

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.feature.chat.R
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth

const val BROWSER_SETTINGS_TITLE = "浏览器"

private enum class Change { DISABLE, CLEAR, SITE, REVOKE }

@Composable
fun BrowserSettingsScreen(onBack: () -> Unit, assistants: Map<String, String>) {
    val supported = remember { BrowserHost.supported() }
    val busy = BrowserProfiles.deletingSite
    val grants = BrowserProfiles.grants
    var change by remember { mutableStateOf<Change?>(null) }
    var selected by remember { mutableStateOf<SiteGrant?>(null) }
    var result by remember { mutableStateOf<Boolean?>(null) }
    val missing = stringResource(R.string.browser_unknown_owner)
    fun perform(action: () -> Unit) {
        result = try { action(); true } catch (e: RuntimeException) {
            android.util.Log.e("AssistantBrowser", "Browser settings change failed", e)
            false
        }
        change = null
    }
    SubPageScaffold(BROWSER_SETTINGS_TITLE, onBack) { padding ->
        LazyColumn(
            Modifier.dalappPageWidth().fillMaxSize().padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            if (!supported) {
                item { Text(BrowserCopy.unavailable) }
                return@LazyColumn
            }
            item {
                SectionCard(stringResource(R.string.browser_keep)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.browser_keep_hint), Modifier.weight(1f).padding(end = 12.dp))
                        Switch(checked = BrowserHost.loginSaved, enabled = busy == null,
                            onCheckedChange = { save ->
                                if (save) perform { BrowserHost.setSaving(true) } else change = Change.DISABLE
                            })
                    }
                }
            }
            item {
                SectionCard(stringResource(R.string.browser_data)) {
                    TextButton(onClick = { change = Change.SITE }, enabled = busy == null && BrowserHost.loginSaved) {
                        Text(stringResource(R.string.browser_clear_site))
                    }
                    TextButton(onClick = { change = Change.CLEAR }, enabled = busy == null) {
                        Text(stringResource(R.string.browser_clear_all), color = MaterialTheme.colorScheme.error)
                    }
                    when {
                        busy != null -> Text(stringResource(R.string.browser_clearing, busy))
                        result == false -> Text(BrowserCopy.saveError, color = MaterialTheme.colorScheme.error)
                        result == true -> Text(stringResource(R.string.browser_updated))
                    }
                }
            }
            item {
                Text(stringResource(R.string.browser_access), style = MaterialTheme.typography.titleMedium)
                if (grants.isEmpty()) Text(stringResource(R.string.browser_access_empty))
            }
            items(grants.sortedWith(compareBy<SiteGrant>({ it.origin }, { assistants[it.assistant] }))) { grant ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(grant.origin)
                        Text(assistants[grant.assistant] ?: missing, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { selected = grant; change = Change.REVOKE }, enabled = busy == null) {
                        Text(stringResource(R.string.browser_access_revoke))
                    }
                }
            }
        }
    }
    val pending = change ?: return
    var input by remember(pending) { mutableStateOf("") }
    val site = remember(input) { deletionSite(input) }
    val label = stringResource(when (pending) {
        Change.DISABLE -> R.string.browser_disable
        Change.CLEAR -> R.string.browser_clear_all
        Change.SITE -> R.string.browser_clear_site
        Change.REVOKE -> R.string.browser_access_revoke
    })
    val dismiss = { change = null }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (pending) {
                    Change.DISABLE -> Text(stringResource(R.string.browser_disable_hint))
                    Change.CLEAR -> Text(stringResource(R.string.browser_clear_hint))
                    Change.REVOKE -> selected?.let { grant ->
                        Text(stringResource(R.string.browser_access_revoke_hint, assistants[grant.assistant] ?: missing, grant.origin))
                    }
                    Change.SITE -> {
                        OutlinedTextField(input, { input = it }, singleLine = true, isError = input.isNotBlank() && site == null,
                            label = { Text(stringResource(R.string.browser_site_input)) })
                        if (site != null) Text(stringResource(R.string.browser_site_hint, site))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = busy == null && (pending != Change.SITE || site != null), onClick = {
                perform {
                    when (pending) {
                        Change.DISABLE -> BrowserHost.setSaving(false)
                        Change.CLEAR -> BrowserHost.clearLogin()
                        Change.SITE -> BrowserHost.clearSite(checkNotNull(site))
                        Change.REVOKE -> BrowserHost.revoke(checkNotNull(selected))
                    }
                }
            }) { Text(if (pending == Change.SITE) stringResource(R.string.browser_clear_confirm) else label) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(BrowserCopy.cancel) } },
    )
}

internal fun deletionSite(input: String): String? {
    val trimmed = input.trim().takeIf { it.isNotEmpty() } ?: return null
    return try {
        val url = browserHttpUrl(if ("://" in trimmed) trimmed else "https://$trimmed")
        url.topPrivateDomain()
    } catch (_: IllegalArgumentException) { null }
}
