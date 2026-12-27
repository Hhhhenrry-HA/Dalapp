package com.henry.dalapp.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.DelegationDevice
import com.henry.dalapp.agent.DelegationSource
import com.henry.dalapp.ui.components.DalappSpacing

@Composable
internal fun DelegatedMessageBubble(text: String, source: DelegationSource, onClick: () -> Unit) {
    val device = stringResource(when (source.device) {
        DelegationDevice.PHONE -> R.string.chat_delegation_phone
        DelegationDevice.SERVER -> R.string.chat_delegation_server
        DelegationDevice.HOST -> R.string.chat_delegation_host
    })
    Surface(
        modifier = Modifier.widthIn(max = 520.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            Text(
                text = stringResource(R.string.chat_delegation_source, source.assistantName, device),
                modifier = Modifier.padding(start = 14.dp, top = 10.dp, end = 14.dp),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
            SelectionContainer(
                modifier = Modifier
                    .heightIn(min = DalappSpacing.TouchTarget)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = stringResource(R.string.chat_message_actions),
                        onClick = onClick,
                    ),
            ) {
                Text(text = text, style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(start = 14.dp, top = 6.dp, end = 14.dp, bottom = 10.dp))
            }
        }
    }
}
