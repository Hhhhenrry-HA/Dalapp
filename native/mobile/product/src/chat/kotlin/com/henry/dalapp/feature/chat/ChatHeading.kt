package com.henry.dalapp.feature.chat

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.DalappSpacing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssistantChatHeading(title: String, presence: AssistantPresence, modifier: Modifier, onProfile: (() -> Unit)?) {
    val status = stringResource(presence.label)
    // TooltipBox applies its modifier to an inner anchor. Keep the top bar's weight on its direct child.
    Box(modifier) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text(status) } },
            state = rememberTooltipState(),
            focusable = false,
        ) {
            ChatHeading(
                title,
                stringResource(R.string.chat_profile),
                onProfile,
                Modifier.semantics(mergeDescendants = true) { stateDescription = status }
            ) {
                PresenceLight(presence)
            }
        }
    }
}

@Composable
internal fun GroupChatHeading(title: String, memberCount: Int, modifier: Modifier, onClick: () -> Unit) {
    BoxWithConstraints(modifier) {
        val countLimit = maxWidth * 0.56f
        ChatHeading(title, stringResource(R.string.group_details), onClick) {
            Text("·", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelMedium)
            Text(
                stringResource(R.string.group_member_count, memberCount),
                Modifier.widthIn(max = countLimit),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ChatHeading(
    title: String,
    actionLabel: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit,
) {
    val action = if (onClick == null) Modifier else Modifier.clip(RoundedCornerShape(12.dp))
        .clickable(role = Role.Button, onClickLabel = actionLabel, onClick = onClick)
    Row(
        modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget).then(action),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            title,
            Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        trailing()
    }
}

@Composable
private fun PresenceLight(presence: AssistantPresence) {
    // The app's surface can differ from the device theme. Wallpaper colors must not change the signal.
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    fun tint(onLight: Long, onDark: Long) = Color(if (dark) onDark else onLight)
    val color = when (presence) {
        AssistantPresence.IDLE -> tint(0xFF32A23D, 0xFF55D66A)
        AssistantPresence.BUSY -> tint(0xFF0961CD, 0xFF65ACFF)
        AssistantPresence.APPROVAL, AssistantPresence.UPGRADE -> tint(0xFFB04800, 0xFFFFAB52)
        AssistantPresence.COMPACTING -> tint(0xFF793AC3, 0xFFC398FF)
        AssistantPresence.OFFLINE -> tint(0xFFD73535, 0xFFFF7772)
        AssistantPresence.CONNECTING -> tint(0xFF57616C, 0xFFADB5BF)
    }
    val halfCycle = when (presence) {
        AssistantPresence.BUSY, AssistantPresence.COMPACTING, AssistantPresence.CONNECTING -> 1_200
        AssistantPresence.APPROVAL -> 650
        AssistantPresence.IDLE, AssistantPresence.OFFLINE, AssistantPresence.UPGRADE -> null
    }
    val pulse = if (halfCycle == null) Modifier else key(halfCycle) {
        val transition = rememberInfiniteTransition(label = "presenceLight")
        val brightness = transition.animateFloat(
            initialValue = 0.7f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(halfCycle), RepeatMode.Reverse),
            label = "brightness",
        )
        // Sample only in the light's layer: no per-frame recomposition or layout of the title.
        Modifier.graphicsLayer { alpha = brightness.value }
    }
    Spacer(Modifier.size(7.dp).then(pulse).background(color, CircleShape))
}

enum class AssistantPresence(val label: Int) {
    IDLE(com.henry.dalapp.designsystem.R.string.status_idle),
    BUSY(com.henry.dalapp.designsystem.R.string.status_replying),
    APPROVAL(com.henry.dalapp.designsystem.R.string.status_waiting_for_you),
    COMPACTING(com.henry.dalapp.designsystem.R.string.status_compacting),
    OFFLINE(R.string.assistant_offline),
    CONNECTING(R.string.assistant_connecting),
    UPGRADE(R.string.assistant_upgrade)
}
