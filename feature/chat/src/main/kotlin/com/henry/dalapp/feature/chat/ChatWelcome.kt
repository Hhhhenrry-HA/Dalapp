package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun ChatWelcome(
    hasPreset: Boolean,
    onConnectComputer: (() -> Unit)?,
    onConfigureModel: () -> Unit,
    onInsertSuggestion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val showSetupHeading = maxHeight >= 200.dp
        Column(
            modifier = Modifier
                .widthIn(max = 440.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 4.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            if (hasPreset) {
                Text(
                    stringResource(R.string.chat_welcome_ask),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    stringResource(R.string.chat_welcome_suggestions_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (suggestionId in listOf(
                    R.string.chat_welcome_suggestion_plan,
                    R.string.chat_welcome_suggestion_write,
                    R.string.chat_welcome_suggestion_learn,
                )) {
                    val suggestion = stringResource(suggestionId)
                    WelcomeAction(
                        title = suggestion,
                        icon = Icons.Rounded.Edit,
                        onClick = { onInsertSuggestion(suggestion) },
                    )
                }
            } else {
                if (showSetupHeading) {
                    Text(
                        stringResource(R.string.chat_welcome_start),
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                WelcomeAction(
                    title = stringResource(R.string.chat_welcome_local),
                    description = stringResource(R.string.chat_welcome_local_hint),
                    icon = Icons.Rounded.Smartphone,
                    onClick = onConfigureModel,
                    prominent = true,
                )
                if (onConnectComputer != null) {
                    WelcomeAction(
                        title = stringResource(R.string.chat_welcome_connect),
                        description = stringResource(R.string.chat_welcome_connect_hint),
                        icon = Icons.Rounded.Computer,
                        onClick = onConnectComputer,
                    )
                }
            }
        }
    }
}

@Composable
private fun WelcomeAction(
    title: String,
    icon: ImageVector,
    onClick: () -> Unit,
    description: String? = null,
    prominent: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.large,
        color = if (prominent) colors.primaryContainer else colors.surfaceContainerLow,
        contentColor = if (prominent) colors.onPrimaryContainer else colors.onSurface,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = if (description == null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall)
                if (description != null) {
                    Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (description != null) {
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}
