package com.henry.dalapp.ui.components

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.henry.dalapp.designsystem.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer

@Composable
fun FileDeliveryDialog(name: String, load: suspend () -> DeliveredFile,
                       onAttach: ((android.net.Uri) -> Unit)? = null, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var file by remember { mutableStateOf<DeliveredFile?>(null) }
    var preview by remember { mutableStateOf<FilePreview?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    var saved by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val chooserTitle = stringResource(R.string.delivery_share)
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val source = file
        if (uri == null || source == null) {
            saving = false
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (uri.scheme != "content") throw IOException()
                    source.file.inputStream().use { input ->
                        val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
                        output.use { FileDelivery.copy(input, it) }
                    }
                }
                saved = true
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = R.string.delivery_save_failed
            } finally {
                saving = false
            }
        }
    }
    LaunchedEffect(Unit) {
        try {
            val output = load()
            file = output
            preview = withContext(Dispatchers.IO) { readPreview(output) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: FileDeliveryLimit) {
            error = R.string.delivery_limit
        } catch (_: Exception) {
            error = R.string.delivery_unavailable
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(file?.name ?: FileDelivery.name(name), maxLines = 3) },
        text = {
            Column {
                when (val content = preview) {
                    is FilePreview.Image -> Image(content.image, file?.name, Modifier.heightIn(max = 340.dp))
                    is FilePreview.Text -> SelectionContainer {
                        Text(content.text, Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()))
                    }
                    FilePreview.External -> Text(stringResource(R.string.delivery_external))
                    null -> if (error == null) CircularProgressIndicator()
                }
                if (saving) Text(stringResource(R.string.delivery_saving))
                if (saved) Text(stringResource(R.string.delivery_saved))
                error?.let { Text(stringResource(it)) }
            }
        },
        confirmButton = {
            FlowRow {
                file?.let { output ->
                    if (onAttach != null) TextButton(enabled = !saving && output.file.canRead() &&
                        output.file.length() <= com.henry.dalapp.agent.MessageAttachment.MAX_BYTES, onClick = {
                        val uri = try { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", output.file) }
                        catch (_: IllegalArgumentException) { null }
                        if (uri == null || !output.file.canRead()) error = R.string.delivery_unavailable
                        else { onAttach(uri); onDismiss() }
                    }) { Text(stringResource(R.string.delivery_attach_chat)) }
                    if (preview == FilePreview.External) {
                        TextButton(enabled = !saving, onClick = {
                            if (!openDelivered(context, output, null)) error = R.string.delivery_open_failed
                        }) { Text(stringResource(R.string.delivery_open)) }
                    }
                    TextButton(enabled = !saving, onClick = {
                        saved = false
                        error = null
                        saving = true
                        try {
                            save.launch(output.name)
                        } catch (_: Exception) {
                            saving = false
                            error = R.string.delivery_save_failed
                        }
                    }) { Text(stringResource(R.string.delivery_save)) }
                    TextButton(enabled = !saving, onClick = {
                        if (!openDelivered(context, output, chooserTitle)) error = R.string.delivery_share_failed
                    }) { Text(stringResource(R.string.delivery_share)) }
                }
                TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.delivery_close)) }
            }
        },
    )
}

private fun openDelivered(context: Context, file: DeliveredFile, shareTitle: String?): Boolean = try {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file.file)
    val intent = if (shareTitle == null) {
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, file.mimeType)
    } else {
        Intent(Intent.ACTION_SEND).setType(file.mimeType).putExtra(Intent.EXTRA_STREAM, uri)
    }.apply {
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(if (shareTitle == null) intent else Intent.createChooser(intent, shareTitle))
    true
} catch (_: Exception) {
    false
}

private sealed interface FilePreview {
    data class Image(val image: ImageBitmap) : FilePreview
    data class Text(val text: String) : FilePreview
    data object External : FilePreview
}

private fun readPreview(file: DeliveredFile): FilePreview {
    if (file.mimeType in setOf("image/png", "image/jpeg", "image/webp", "image/gif", "image/bmp")) {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.file.path, options)
        val side = maxOf(options.outWidth, options.outHeight)
        if (side !in 1..32768 || minOf(options.outWidth, options.outHeight) <= 0) return FilePreview.External
        val sample = Integer.highestOneBit((side / 1280).coerceAtLeast(1))
        val bitmap = BitmapFactory.decodeFile(file.file.path, BitmapFactory.Options().apply { inSampleSize = sample })
        return bitmap?.let { FilePreview.Image(it.asImageBitmap()) } ?: FilePreview.External
    }
    if ((file.mimeType.startsWith("text/") || file.mimeType in setOf("application/json", "application/xml")) && file.file.length() <= 64 * 1024) {
        val text = runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.file.readBytes())).toString() }.getOrNull()
        if (text != null && '\u0000' !in text) return FilePreview.Text(text)
    }
    return FilePreview.External
}
