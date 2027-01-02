package com.henry.dalapp.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.BreakIterator
import java.util.Locale

/** Existing chat/directory identity and its current display name, not a new profile object. */
data class ChatAvatarMember(val key: String, val name: String)

data class ChatAvatarCatalog(
    val photos: Map<String, File> = emptyMap(),
    val groups: Map<String, List<ChatAvatarMember>> = emptyMap(),
    val titles: Map<String, String> = emptyMap(),
)

val LocalChatAvatarCatalog = staticCompositionLocalOf { ChatAvatarCatalog() }

/** Chat and directory avatars are decorative alongside the existing accessible sender name. */
@Composable
fun ChatAvatar(key: String, name: String, modifier: Modifier = Modifier) {
    val catalog = LocalChatAvatarCatalog.current
    val photo = catalog.photos[key]
    val picture = avatarBitmap(photo)
    val members = catalog.groups[key].orEmpty().take(4)
    val frame = modifier.size(36.dp).clip(RoundedCornerShape(24)).clearAndSetSemantics {}
    when {
        picture != null -> AvatarTile(key, name, picture, frame)
        members.size >= 2 -> GroupAvatar(members, catalog.photos, frame)
        members.size == 1 -> {
            val member = members.single()
            AvatarTile(member.key, member.name, avatarBitmap(catalog.photos[member.key]), frame)
        }
        else -> AvatarTile(key, name, null, frame)
    }
}

@Composable
private fun GroupAvatar(members: List<ChatAvatarMember>, photos: Map<String, File>, modifier: Modifier) {
    val rows = if (members.size == 2) listOf(members) else members.chunked(2)
    Column(modifier.background(MaterialTheme.colorScheme.surface), verticalArrangement = Arrangement.spacedBy(1.dp)) {
        for (row in rows) Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
            for (member in row) androidx.compose.runtime.key(member.key) {
                AvatarTile(member.key, member.name, avatarBitmap(photos[member.key]), Modifier.weight(1f).fillMaxSize())
            }
        }
    }
}

@Composable
private fun AvatarTile(key: String, name: String, picture: ImageBitmap?, modifier: Modifier) {
    if (picture != null) {
        Image(picture, contentDescription = null, modifier = modifier, contentScale = ContentScale.Crop)
        return
    }
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (Math.floorMod(key.hashCode(), 4)) {
        0 -> colors.primaryContainer to colors.onPrimaryContainer
        1 -> colors.secondaryContainer to colors.onSecondaryContainer
        2 -> colors.tertiaryContainer to colors.onTertiaryContainer
        else -> colors.surfaceContainerHighest to colors.onSurface
    }
    val initial = remember(name) { avatarInitial(name) }
    BoxWithConstraints(modifier.background(container), contentAlignment = Alignment.Center) {
        val size = (minOf(maxWidth, maxHeight).value * 0.46f).coerceAtLeast(1f).sp
        Text(initial, color = content, fontSize = size, lineHeight = size, fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip)
    }
}

@Composable
private fun avatarBitmap(photo: File?): ImageBitmap? {
    val loaded by produceState<Pair<File, ImageBitmap?>?>(null, photo) {
        value = photo?.let { file ->
            file to withContext(Dispatchers.IO) {
                // The catalog supplies only normalized images in the store's private directory.
                BitmapFactory.decodeFile(file.path)?.asImageBitmap()
            }
        }
    }
    return loaded?.takeIf { it.first == photo }?.second
}

internal fun avatarInitial(name: String): String {
    val display = name.trim()
    if (display.isEmpty()) return "?"
    val segment = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(display) }
    val initial = display.substring(0, segment.following(0))
    return initial.uppercase(Locale.ROOT).takeIf { it.codePointCount(0, it.length) == 1 } ?: initial
}
