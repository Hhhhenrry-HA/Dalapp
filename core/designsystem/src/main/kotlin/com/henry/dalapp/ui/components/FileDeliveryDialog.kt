package com.henry.dalapp.ui.components

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.rememberUpdatedState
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer

class FileDeliveryActions internal constructor(
    val opening: Boolean,
    private val onOpen: () -> Unit,
    private val onShowDetails: () -> Unit,
) {
    fun open() = onOpen()
    fun showDetails() = onShowDetails()
}

private sealed interface DeliveryDialogState {
    data object LoadFresh : DeliveryDialogState
    data class Ready(val file: DeliveredFile, val initialError: Int? = null) : DeliveryDialogState
    data class Failed(val cause: Exception) : DeliveryDialogState
}

/**
 * 统一文件交付交互：单击一步打开（图片直接全屏、小纯文本直接内嵌阅读、其余文件直调系统应用并在无应用时回退面板），
 * 长按或次要入口直接打开完整操作面板（预览、另存、分享、继续修改、附到草稿）。
 */
@Composable
fun rememberFileDeliveryActions(
    name: String,
    load: suspend () -> DeliveredFile,
    onAttach: ((Uri) -> Unit)? = null,
    onContinueEditing: (() -> Unit)? = null,
    externalPreview: (@Composable (loadBytes: () -> ByteArray) -> Unit)? = null,
    unavailableMessage: Int? = null,
    onFinished: (() -> Unit)? = null,
): FileDeliveryActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentLoad by rememberUpdatedState(load)
    val currentOnFinished by rememberUpdatedState(onFinished)
    val chooserTitle = stringResource(R.string.delivery_share)
    var opening by remember { mutableStateOf(false) }
    var dialogState by remember { mutableStateOf<DeliveryDialogState?>(null) }
    var fullScreenFile by remember { mutableStateOf<DeliveredFile?>(null) }
    var fullScreenError by remember { mutableStateOf<Int?>(null) }

    val openAction: () -> Unit = {
        if (!opening) {
            opening = true
            scope.launch {
                try {
                    val staged = currentLoad()
                    currentCoroutineContext().ensureActive()
                    val preview = withContext(Dispatchers.IO) { readPreview(staged) }
                    currentCoroutineContext().ensureActive()
                    when (preview) {
                        is FilePreview.Image -> {
                            fullScreenError = null
                            fullScreenFile = staged
                        }
                        is FilePreview.Text -> {
                            dialogState = DeliveryDialogState.Ready(staged)
                        }
                        FilePreview.External -> {
                            if (openDelivered(context, staged)) {
                                currentOnFinished?.invoke()
                            } else {
                                dialogState = DeliveryDialogState.Ready(staged, initialError = R.string.delivery_open_failed)
                            }
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    dialogState = DeliveryDialogState.Failed(failure)
                } finally {
                    opening = false
                }
            }
        }
    }

    val showDetailsAction: () -> Unit = {
        fullScreenFile = null
        fullScreenError = null
        dialogState = DeliveryDialogState.LoadFresh
    }

    dialogState?.let { state ->
        FileDeliveryDialogInternal(
            name = name,
            load = when (state) {
                DeliveryDialogState.LoadFresh -> currentLoad
                is DeliveryDialogState.Ready -> ({ state.file })
                is DeliveryDialogState.Failed -> ({ throw state.cause })
            },
            initialError = (state as? DeliveryDialogState.Ready)?.initialError,
            onAttach = onAttach,
            onContinueEditing = onContinueEditing,
            externalPreview = externalPreview,
            unavailableMessage = unavailableMessage,
            onDismiss = {
                dialogState = null
                currentOnFinished?.invoke()
            },
        )
    }

    fullScreenFile?.let { output ->
        FullScreenImageDialog(
            file = output.file,
            title = output.name,
            mimeType = output.mimeType,
            onDismiss = {
                fullScreenFile = null
                fullScreenError = null
                currentOnFinished?.invoke()
            },
            onShare = {
                fullScreenError = if (openDelivered(context, output, chooserTitle)) null else R.string.delivery_share_failed
            },
            onMore = {
                fullScreenFile = null
                fullScreenError = null
                dialogState = DeliveryDialogState.Ready(output)
            },
            errorMessage = fullScreenError?.let { stringResource(it) },
        )
    }

    return FileDeliveryActions(opening = opening, onOpen = openAction, onShowDetails = showDetailsAction)
}

@Composable
fun FileDeliveryDialog(name: String, load: suspend () -> DeliveredFile,
                       onAttach: ((android.net.Uri) -> Unit)? = null,
                       onContinueEditing: (() -> Unit)? = null,
                       externalPreview: (@Composable (loadBytes: () -> ByteArray) -> Unit)? = null,
                       unavailableMessage: Int? = null,
                       onDismiss: () -> Unit) {
    FileDeliveryDialogInternal(
        name = name,
        load = load,
        initialError = null,
        onAttach = onAttach,
        onContinueEditing = onContinueEditing,
        externalPreview = externalPreview,
        unavailableMessage = unavailableMessage,
        onDismiss = onDismiss,
    )
}

@Composable
private fun FileDeliveryDialogInternal(
    name: String,
    load: suspend () -> DeliveredFile,
    initialError: Int?,
    onAttach: ((android.net.Uri) -> Unit)?,
    onContinueEditing: (() -> Unit)?,
    externalPreview: (@Composable (loadBytes: () -> ByteArray) -> Unit)?,
    unavailableMessage: Int?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var file by remember { mutableStateOf<DeliveredFile?>(null) }
    var preview by remember { mutableStateOf<FilePreview?>(null) }
    var error by remember(initialError) { mutableStateOf(initialError) }
    var saved by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var fullScreenFile by remember { mutableStateOf<DeliveredFile?>(null) }
    var fullScreenError by remember { mutableStateOf<Int?>(null) }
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
            error = unavailableMessage ?: R.string.delivery_unavailable
        }
    }
    val actions: @Composable () -> Unit = {
        FlowRow {
            file?.let { output ->
                if (onContinueEditing != null) TextButton(enabled = !saving, onClick = {
                    onContinueEditing()
                    onDismiss()
                }) { Text(stringResource(R.string.delivery_continue_editing)) }
                if (onAttach != null) TextButton(enabled = !saving && output.file.canRead() &&
                    output.file.length() <= com.henry.dalapp.agent.MessageAttachment.MAX_BYTES, onClick = {
                    val uri = try { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", output.file) }
                    catch (_: IllegalArgumentException) { null }
                    if (uri == null || !output.file.canRead()) error = R.string.delivery_unavailable
                    else { onAttach(uri); onDismiss() }
                }) { Text(stringResource(R.string.delivery_attach_chat)) }
                if (preview == FilePreview.External || preview is FilePreview.Text) {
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
    }
    val document = preview as? FilePreview.Text
    if (document != null) {
        val close = { if (!saving) onDismiss() }
        androidx.compose.ui.window.Dialog(onDismissRequest = close,
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val title = file?.name ?: FileDelivery.name(name)
            SubPageScaffold(title, close) { padding ->
                Column(Modifier.fillMaxSize().padding(padding).dalappPageWidth().padding(DalappSpacing.Page)) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        SelectionContainer {
                            if (title.endsWith(".md", true) || title.endsWith(".markdown", true)) {
                                com.henry.dalapp.ui.markdown.MarkdownText(document.text, Modifier.fillMaxWidth())
                            } else Text(document.text)
                        }
                    }
                    if (saving) Text(stringResource(R.string.delivery_saving))
                    if (saved) Text(stringResource(R.string.delivery_saved))
                    error?.let { Text(stringResource(it)) }
                    actions()
                }
            }
        }
        return
    }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(file?.name ?: FileDelivery.name(name), maxLines = 3) },
        text = {
            Column {
                when (val content = preview) {
                    is FilePreview.Image -> Image(
                        content.image,
                        file?.name,
                        Modifier.heightIn(max = 340.dp).clickable(onClickLabel = stringResource(R.string.delivery_fullscreen_image)) {
                            fullScreenError = null
                            fullScreenFile = file
                        },
                    )
                    is FilePreview.Text -> Unit // Full-page preview above.
                    FilePreview.External -> {
                        val output = file
                        if (externalPreview != null && output != null) externalPreview { output.file.readBytes() }
                        else Text(stringResource(R.string.delivery_external))
                    }
                    null -> if (error == null) CircularProgressIndicator()
                }
                if (saving) Text(stringResource(R.string.delivery_saving))
                if (saved) Text(stringResource(R.string.delivery_saved))
                error?.let { Text(stringResource(it)) }
            }
        },
        confirmButton = actions,
    )
    fullScreenFile?.let { output ->
        FullScreenImageDialog(
            file = output.file,
            title = output.name,
            mimeType = output.mimeType,
            onDismiss = {
                fullScreenFile = null
                fullScreenError = null
            },
            onShare = {
                if (openDelivered(context, output, chooserTitle)) {
                    fullScreenError = null
                } else {
                    fullScreenError = R.string.delivery_share_failed
                    error = R.string.delivery_share_failed
                }
            },
            errorMessage = fullScreenError?.let { stringResource(it) },
        )
    }
}

internal data class ExternalTarget(val packageName: String, val className: String)

internal sealed interface ExternalViewPlan {
    data object None : ExternalViewPlan
    data class Direct(val target: ExternalTarget) : ExternalViewPlan
    data object DefaultExternal : ExternalViewPlan
    data class ChooserExcluding(val excludedSelf: List<ExternalTarget>) : ExternalViewPlan
}

internal fun planExternalView(
    selfPackage: String,
    candidates: List<ExternalTarget>,
    defaultResolved: ExternalTarget?,
): ExternalViewPlan {
    val external = candidates.filter { it.packageName != selfPackage }.distinct()
    if (external.isEmpty()) return ExternalViewPlan.None
    if (external.size == 1) return ExternalViewPlan.Direct(external.single())
    if (defaultResolved != null && defaultResolved.packageName != selfPackage && defaultResolved in external) {
        return ExternalViewPlan.DefaultExternal
    }
    val selfTargets = candidates.filter { it.packageName == selfPackage }.distinct()
    return ExternalViewPlan.ChooserExcluding(selfTargets)
}

private fun queryIntentTargets(pm: PackageManager, intent: Intent): List<ExternalTarget> {
    val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
    } else {
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
    }
    return matches.mapNotNull { info ->
        val activity = info.activityInfo ?: return@mapNotNull null
        ExternalTarget(activity.packageName, activity.name)
    }.distinct()
}

private fun resolveDefaultTarget(pm: PackageManager, intent: Intent): ExternalTarget? {
    val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
    } else {
        @Suppress("DEPRECATION")
        pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
    }
    val activity = resolved?.activityInfo ?: return null
    return ExternalTarget(activity.packageName, activity.name)
}

fun openDelivered(context: Context, file: DeliveredFile, shareTitle: String? = null): Boolean = try {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file.file)
    val intent = if (shareTitle == null) {
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, file.mimeType)
    } else {
        Intent(Intent.ACTION_SEND).setType(file.mimeType).putExtra(Intent.EXTRA_STREAM, uri)
    }.apply {
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val pm = context.packageManager
    val selfPackage = context.packageName
    fun chooser(excluded: List<ExternalTarget>) = Intent.createChooser(intent, shareTitle).apply {
        if (excluded.isNotEmpty()) {
            putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, excluded.map { ComponentName(it.packageName, it.className) }.toTypedArray())
        }
    }
    val candidates = queryIntentTargets(pm, intent)
    val launchIntent = if (shareTitle == null) {
        when (val plan = planExternalView(selfPackage, candidates, resolveDefaultTarget(pm, intent))) {
            ExternalViewPlan.None -> null
            is ExternalViewPlan.Direct -> intent.setComponent(ComponentName(plan.target.packageName, plan.target.className))
            ExternalViewPlan.DefaultExternal -> intent
            is ExternalViewPlan.ChooserExcluding -> chooser(plan.excludedSelf)
        }
    } else {
        chooser(candidates.filter { it.packageName == selfPackage })
    }
    if (launchIntent != null) context.startActivity(launchIntent)
    launchIntent != null
} catch (_: Exception) {
    false
}

fun isInlineTextPreview(mimeType: String, sizeBytes: Long): Boolean =
    (mimeType.startsWith("text/") || mimeType in setOf("application/json", "application/xml")) && sizeBytes <= 64 * 1024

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
    if (isInlineTextPreview(file.mimeType, file.file.length())) {
        val text = runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.file.readBytes())).toString() }.getOrNull()
        if (text != null && '\u0000' !in text) return FilePreview.Text(text)
    }
    return FilePreview.External
}
