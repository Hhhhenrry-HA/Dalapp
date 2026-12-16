package com.henry.dalapp

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember

/** A pending selection belongs to this page only, never to the next device. */
@Composable
internal fun rememberDocumentChooser(): WebChromeClient {
    val selection = remember { DocumentSelection() }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        // ACTION_OPEN_DOCUMENT returns multiple selections in ClipData, single ones in data.
        val uris = ActivityResultContracts.OpenMultipleDocuments().parseResult(result.resultCode, result.data)
        selection.finish(uris.filter { it.scheme == "content" }.takeIf { it.isNotEmpty() }?.toTypedArray())
    }
    DisposableEffect(selection) { onDispose { selection.finish(null) } }
    return remember(launcher) {
        object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                if (params.mode != FileChooserParams.MODE_OPEN && params.mode != FileChooserParams.MODE_OPEN_MULTIPLE) return false
                if (selection.pending != null) return false
                val mimeTypes = params.acceptTypes.flatMap { it.split(',') }.map { it.trim() }.filter { '/' in it }
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mimeTypes.singleOrNull() ?: "*/*"
                    if (mimeTypes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                }
                selection.pending = callback
                try {
                    launcher.launch(intent)
                } catch (_: ActivityNotFoundException) {
                    selection.finish(null)
                }
                return true
            }
        }
    }
}

private class DocumentSelection {
    var pending: ValueCallback<Array<Uri>>? = null
    fun finish(uris: Array<Uri>?) {
        val callback = pending ?: return
        pending = null
        callback.onReceiveValue(uris)
    }
}
