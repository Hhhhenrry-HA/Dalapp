package com.henry.dalapp.network

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.contract.resident.WireLogin as BrowserProfiles
import com.henry.dalapp.contract.resident.WireSite as SiteGrant
import com.henry.dalapp.contract.resident.WireBrowserCommand as Browser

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
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth



private enum class Change { DISABLE, CLEAR, SITE, REVOKE }

@Composable
internal fun BrowserSettingsScreen(resident: AndroidResident, onBack: () -> Unit, assistants: Map<String, String>) {
    val supported = remember { profileSupport() }
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf<BrowserProfiles?>(null) }
    var busy by remember { mutableStateOf(false) }
    val grants = settings?.grants.orEmpty()
    var change by remember { mutableStateOf<Change?>(null) }
    var selected by remember { mutableStateOf<SiteGrant?>(null) }
    var result by remember { mutableStateOf<Boolean?>(null) }
    val missing = stringResource(R.string.browser_unknown_owner)
    val title = stringResource(R.string.web_tool_name)
    suspend fun refresh() {
        try { settings = resident.browserSettings() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { settings = null; result = false }
    }
    LaunchedEffect(resident) { refresh() }
    val ready = !busy && settings != null
    val clearing = settings?.clearing?.site
    fun perform(action: suspend (BrowserProfiles) -> BrowserProfiles) {
        if (busy) return
        val before = settings ?: return
        busy = true
        change = null
        scope.launch {
            try { settings = action(before); result = true }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { result = false; refresh() }
            finally { busy = false }
        }
    }
    SubPageScaffold(title, onBack) { padding ->
        LazyColumn(
            Modifier.dalappPageWidth().fillMaxSize().padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            // Only login storage needs a working WebView. Existing grants
            // belong to the phone and remain revocable while it is unavailable.
            if (!supported) item { Text(stringResource(R.string.web_unsupported)) }
            if (supported) item {
                SectionCard(stringResource(R.string.browser_keep)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.browser_keep_hint), Modifier.weight(1f).padding(end = 12.dp))
                        Switch(checked = (settings?.enabled == true), enabled = ready,
                            onCheckedChange = { save ->
                                if (save) perform { resident.changeLogin(it, Browser.SaveLogin(it.revision, true)) } else change = Change.DISABLE
                            })
                    }
                }
            }
            if (supported) item {
                SectionCard(stringResource(R.string.browser_data)) {
                    TextButton(onClick = { change = Change.SITE }, enabled = ready && clearing == null && settings?.enabled == true) {
                        Text(stringResource(R.string.browser_clear_site))
                    }
                    TextButton(onClick = { change = Change.CLEAR }, enabled = ready) {
                        Text(stringResource(R.string.browser_clear_all), color = MaterialTheme.colorScheme.error)
                    }
                    if (!busy && clearing != null) {
                        Text(stringResource(R.string.web_clear_interrupted, clearing), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { perform { resident.finishSiteClear(it) } }) {
                            Text(stringResource(R.string.web_clear_resume))
                        }
                    }
                }
            }
            item {
                when {
                    busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    result == false -> Text(stringResource(R.string.web_problem), color = MaterialTheme.colorScheme.error)
                    result == true -> Text(stringResource(R.string.browser_updated))
                }
                Text(stringResource(R.string.browser_access), style = MaterialTheme.typography.titleMedium)
                if (settings != null && grants.isEmpty()) Text(stringResource(
                    if (supported) R.string.browser_access_empty else R.string.web_no_grants))
            }
            items(grants.sortedWith(compareBy<SiteGrant>({ it.origin }, { assistants[it.assistant] }))) { grant ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(grant.origin)
                        Text(assistants[grant.assistant] ?: missing, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { selected = grant; change = Change.REVOKE }, enabled = ready) {
                        Text(stringResource(R.string.browser_access_revoke))
                    }
                }
            }
        }
    }
    val pending = change ?: return
    var input by remember(pending) { mutableStateOf("") }
    var site by remember(input) { mutableStateOf<String?>(null) }
    var checked by remember(input) { mutableStateOf(false) }
    var failed by remember(input) { mutableStateOf(false) }
    LaunchedEffect(input, resident) {
        if (input.isBlank()) return@LaunchedEffect
        val address = input
        delay(150)
        try {
            site = resident.browserCall(Browser.SiteScope(address)).jsonPrimitive.contentOrNull
            checked = true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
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
                        OutlinedTextField(input, { input = it }, singleLine = true, isError = failed || (checked && site == null),
                            label = { Text(stringResource(R.string.browser_site_input)) })
                        if (failed) Text(stringResource(R.string.web_problem))
                        else if (checked && site == null) Text(stringResource(R.string.web_site_invalid))
                        site?.let { Text(stringResource(R.string.browser_site_hint, it)) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = ready && (pending != Change.SITE || site != null), onClick = {
                perform { before ->
                    val action = when (pending) {
                        Change.DISABLE -> Browser.SaveLogin(before.revision, false)
                        Change.CLEAR -> Browser.Clear(before.revision)
                        Change.SITE -> Browser.Erase(before.revision, checkNotNull(site), input)
                        Change.REVOKE -> Browser.Revoke(before.revision, checkNotNull(selected))
                    }
                    resident.changeLogin(before, action)
                }
            }) { Text(if (pending == Change.SITE) stringResource(R.string.browser_clear_confirm) else label) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}
