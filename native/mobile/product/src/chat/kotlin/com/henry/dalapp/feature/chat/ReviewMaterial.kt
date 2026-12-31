package com.henry.dalapp.feature.chat

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import com.henry.dalapp.speech.LocalAudio
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.markdown.CopyFeedback
import com.henry.dalapp.ui.markdown.MarkdownText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

private fun String.displayable() = none { char ->
    (char.isISOControl() && char != '\n' && char != '\t' && char != '\r') ||
        char in '\u202a'..'\u202e' || char in '\u2066'..'\u2069' ||
        char == '\u200e' || char == '\u200f' || char == '\u061c'
} && !replace("\r\n", "").contains('\r')

internal fun String.destinationLabel() = displayable() && none {
    it == '\u2028' || it == '\u2029' || it.category == CharCategory.FORMAT
}

internal fun String.checkedLabel() = also { require(destinationLabel() && !contains('\n') && !contains('\t')) }

internal sealed interface Material {
    class Label(val resource: Int, vararg val args: Any) : Material
    class Version(val file: JsonObject) : Material {
        val name = file.string("path").checkedLabel()
    }
    class Plain(val text: String) : Material
    class Comparison(val rows: List<ChangeLine>) : Material
    class Picture(val bitmap: android.graphics.Bitmap) : Material
    class Recording(val bytes: ByteArray) : Material

    @Composable
    fun Render() {
        when (this) {
            is Label -> Text(stringResource(resource, *args), style = MaterialTheme.typography.titleMedium)

            is Version -> Text(
                stringResource(R.string.resident_file_label, name, file.number("revision")),
                style = MaterialTheme.typography.titleMedium
            )

            is Plain -> SelectionContainer { Text(text) }
            is Comparison -> DiffView(rows)

            is Picture -> Image(bitmap.asImageBitmap(), null, Modifier.fillMaxWidth())
            is Recording -> {
                val audio = LocalAudio.current
                val id = remember(this) { java.util.UUID.randomUUID().toString() }
                val player = audio.player
                val status by player.playback.collectAsState()
                DisposableEffect(id, player) {
                    onDispose { if (player.active == id) player.stopPlayback() }
                }
                OutlinedButton(enabled = !audio.capturing(), onClick = {
                    if (audio.visible && !audio.busy) player.listen(id, bytes)
                }) {
                    Icon(Icons.Rounded.PlayArrow, null)
                    Text(stringResource(R.string.chat_media_voice))
                }
                if (status.sourceId == id) SpeechPlaybackControls(status, player::pause, player::resume,
                    player::seek, player::speed, player::stopPlayback)
            }
        }
    }
}

internal fun MutableList<Material>.plain(text: String) {
    require(text.displayable())
    if (text.isEmpty()) add(Material.Label(R.string.resident_empty_file))
    var start = 0
    while (start < text.length) {
        var end = minOf(text.length, start + 4096)
        if (text[end - 1].isHighSurrogate()) end--
        check(end > start)
        add(Material.Plain(text.substring(start, end)))
        start = end
    }
}

internal fun MutableList<Material>.preview(kind: String, data: ByteArray) {
    if (kind == "text") return plain(data.decodeToString(throwOnInvalidSequence = true))
    if (kind == "audio") {
        add(Material.Recording(data))
        return
    }
    require(kind == "image")
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, options)
    require(options.outWidth > 0 && options.outHeight > 0)
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1536) options.inSampleSize *= 2
    add(Material.Picture(checkNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, options))))
}
