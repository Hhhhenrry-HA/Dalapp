package com.henry.dalapp.ui.screens

import com.henry.dalapp.contract.resident.*

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Analytics
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.FactCheck
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.dalappPageWidth
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.navigation.Route
import kotlinx.coroutines.CancellationException

private data class SettingsEntry(
    val icon: ImageVector,
    val title: Int,
    val destination: Route,
    val summary: String? = null,
)

private data class SettingsSection(val title: Int, val entries: List<SettingsEntry>)

private data class HubOverview(val services: Int, val delivery: Boolean, val tools: WireToolSummary)

@Composable
internal fun SettingsHubScreen(
    resident: AndroidResident,
    appearance: String?,
    onNavigate: (Route) -> Unit,
    onBack: () -> Unit,
) {
    var summary by remember(resident) { mutableStateOf<HubOverview?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(resident, attempt) {
        failed = false
        try {
            summary = resident.read {
                HubOverview(
                    WireServiceCatalog.read(command(Command.ProviderCatalog)).services.size,
                    WireReplySettings.read(command(Command.ReplySettings)).enabled,
                    WireToolSummary.read(tools(WireToolCommand.Summary)),
                )
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    @Composable fun provider(key: String?) = key?.let { stringResource(it.providerLabel) }
    @Composable fun count(value: Int?) = value?.takeIf { it > 0 }
        ?.let { stringResource(R.string.settings_enabled_count, it) }
    val settingsSections = listOf(
        SettingsSection(R.string.settings_models, listOf(
            SettingsEntry(Icons.Rounded.Tune, R.string.resident_services, Route.Presets(null),
                summary?.services?.takeIf { it > 0 }?.let { stringResource(R.string.settings_services_count, it) }),
            SettingsEntry(Icons.Rounded.Compress, R.string.context_settings_title, Route.CompactionSettings),
        )),
        SettingsSection(R.string.settings_multimedia, listOf(
            SettingsEntry(Icons.Rounded.Image, R.string.settings_drawing, Route.ImageGeneration, provider(summary?.tools?.image)),
            SettingsEntry(Icons.Rounded.Mic, R.string.speech_settings_title, Route.Speech),
        )),
        SettingsSection(R.string.settings_extensions, listOf(
            SettingsEntry(Icons.Rounded.FactCheck, R.string.settings_delivery, Route.DeliverResponse,
                if (summary?.delivery == true) stringResource(R.string.addon_active) else null),
            SettingsEntry(Icons.Rounded.Public, R.string.settings_search, Route.WebSearch, provider(summary?.tools?.web)),
            SettingsEntry(Icons.Rounded.Public, R.string.web_tool_name, Route.BrowserSettings),
            SettingsEntry(Icons.Rounded.AutoAwesome, R.string.skills_title, Route.Skills(), count(summary?.tools?.skills)),
            SettingsEntry(Icons.Rounded.Extension, R.string.settings_mcp, Route.Mcp, count(summary?.tools?.mcp)),
        )),
        SettingsSection(R.string.settings_local_data, listOf(
            SettingsEntry(Icons.Rounded.Analytics, R.string.usage_title, Route.Diagnostics),
            SettingsEntry(Icons.Rounded.Backup, R.string.archive_title, Route.Backup),
        )),
        SettingsSection(R.string.settings_application, listOf(
            SettingsEntry(Icons.Rounded.Palette, R.string.settings_appearance, Route.Appearance, appearance),
            SettingsEntry(Icons.Rounded.Notifications, R.string.task_notifications_title, Route.TaskAlerts),
            SettingsEntry(Icons.Rounded.Extension, R.string.integration_screen_title, Route.System),
        )),
    )
    SubPageScaffold(stringResource(R.string.assistant_drawer_settings), onBack) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = DalappSpacing.Page, end = DalappSpacing.Page, bottom = DalappSpacing.Section),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (failed) item {
                TextButton({ attempt++ }) { Text(stringResource(R.string.settings_overview_retry)) }
            }
            settingsSections.forEach { section ->
                item(key = section.title) {
                    SettingsGroup(section, onNavigate)
                }
            }
        }
    }
}

/** 分段卡片组：组内各行独立成块、首尾大圆角、中间小圆角，行间留缝不画分隔线。 */
@Composable
private fun SettingsGroup(section: SettingsSection, onNavigate: (Route) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = stringResource(section.title),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = DalappSpacing.Page, bottom = DalappSpacing.Small).semantics { heading() },
        )
        val last = section.entries.lastIndex
        section.entries.forEachIndexed { index, entry ->
            val outer = 20.dp
            val inner = 6.dp
            Surface(
                onClick = { onNavigate(entry.destination) },
                shape = RoundedCornerShape(
                    topStart = if (index == 0) outer else inner,
                    topEnd = if (index == 0) outer else inner,
                    bottomStart = if (index == last) outer else inner,
                    bottomEnd = if (index == last) outer else inner,
                ),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
                ) {
                    Icon(
                        entry.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    val summary = entry.summary?.takeIf { it.isNotBlank() }
                    if (summary != null && LocalDensity.current.fontScale > 1.3f) {
                        Column(Modifier.weight(1f)) {
                            SettingsTitle(stringResource(entry.title))
                            SettingsSummary(summary)
                        }
                    } else if (summary != null) {
                        SettingsTitle(stringResource(entry.title))
                        SettingsSummary(summary, Modifier.weight(1f), TextAlign.End)
                    } else {
                        SettingsTitle(stringResource(entry.title), Modifier.weight(1f))
                    }
                    Icon(
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsTitle(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
}

@Composable
private fun SettingsSummary(summary: String, modifier: Modifier = Modifier, alignment: TextAlign = TextAlign.Start) {
    Text(summary, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = alignment)
}
