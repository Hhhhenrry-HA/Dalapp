package com.henry.dalapp.feature.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.env.office.OfficeDocuments
import com.henry.dalapp.ui.components.FullScreenImageDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

internal fun JsonObject.officePageText(resources: android.content.res.Resources, extraWarnings: List<String> = emptyList()): String {
    val format = text("format")
    if (format == "pptx") return buildList {
        val warnings = strings("warnings") + extraWarnings
        if (warnings.any { it.startsWith("possible_overflow:") }) add(resources.getString(R.string.product_slide_overflow))
        if (warnings.any { it.startsWith("out_of_bounds:") }) add(resources.getString(R.string.product_slide_outside))
        if (warnings.any { it.startsWith("possible_overlap:") }) add(resources.getString(R.string.product_slide_overlap))
        val shapes = objects("shapes")
        for (shape in shapes) shape.text("text")?.takeIf(String::isNotBlank)?.let { add(it) }
        for (chart in shapes) {
            val rows = chart.objects("chartSeries").mapNotNull { series ->
                val values = series.strings("values")
                if (values.isEmpty()) return@mapNotNull null
                val label = series.text("name")?.takeIf(String::isNotBlank)?.let { "$it：" }.orEmpty()
                label + values.joinToString(" · ") + if (series.flag("partial")) " …" else ""
            }
            if (rows.isNotEmpty()) {
                add(resources.getString(R.string.product_slide_chart_values))
                chart.text("name")?.takeIf(String::isNotBlank)?.let { add(it) }
                addAll(rows)
            }
        }
    }.joinToString("\n")
    return objects("items").joinToString("\n") { item ->
        val value = item.text("text").orEmpty()
        if (format == "xlsx") "${item.text("sheet")} · ${item.text("cell")}   $value" else value
    }
}

private const val DISPLAY_LIMIT = 8192
private class ProductPage(val count: Int, val note: Int, val text: String, val image: ImageBitmap?)

/** Read the verified staging copy, not the workspace path. No uploads, new chat rows or saved bitmaps. */
@Composable
internal fun OfficeProductPreview(startPage: Int, load: () -> ByteArray) {
    val resources = LocalContext.current.resources
    var page by remember(startPage) { mutableIntStateOf(startPage) }
    var count by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(true) }
    var content by remember { mutableStateOf<ProductPage?>(null) }
    var fullScreen by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(page, resources) {
        busy = true
        content = null
        val number = page
        try {
            val selected = withContext(Dispatchers.IO) {
                val data = OfficeDocuments.inspect(load(), number)
                val pages = checkNotNull(data.number("pageCount"))
                val format = data.text("format")
                val note = when (format) {
                    "pptx" -> R.string.product_slide_layout
                    "xlsx" -> R.string.product_cells_preview
                    else -> R.string.product_text_preview
                }
                val rendered = if (format == "pptx") SlideDiagram(resources).render(data) else null
                try {
                    val text = data.officePageText(resources, rendered?.warnings.orEmpty())
                    ProductPage(pages, note, text, rendered?.bitmap?.asImageBitmap())
                } catch (failure: Throwable) {
                    rendered?.bitmap?.recycle()
                    throw failure
                }
            }
            count = selected.count
            content = selected
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Unsupported Office features must not prevent opening, saving or sharing the actual file.
            content = null
        } finally {
            busy = false
        }
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
        val current = content
        when {
            busy -> CircularProgressIndicator()
            current == null -> Text(stringResource(R.string.product_preview_failed))
            else -> key(page) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(current.note), style = MaterialTheme.typography.bodySmall)
                    current.image?.let {
                        Image(
                            it,
                            stringResource(R.string.product_slide_layout),
                            Modifier.fillMaxWidth().heightIn(max = 210.dp).clickable(
                                onClickLabel = stringResource(com.henry.dalapp.designsystem.R.string.delivery_fullscreen_image),
                            ) { fullScreen = it },
                        )
                    }
                    if (current.text.isNotBlank()) {
                        SelectionContainer { Text(current.text.take(DISPLAY_LIMIT)) }
                        if (current.text.length > DISPLAY_LIMIT) Text(stringResource(R.string.product_page_truncated))
                    } else if (current.image == null) Text(stringResource(R.string.product_empty_page))
                }
            }
        }
        if (count > 1 || page > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !busy && page > 1, onClick = { page-- }) { Text(stringResource(R.string.product_previous)) }
            if (count > 0) Text(stringResource(R.string.product_page, page, count))
            TextButton(enabled = !busy && page < count, onClick = { page++ }) { Text(stringResource(R.string.product_next)) }
        }
    }
    fullScreen?.let { image ->
        FullScreenImageDialog(image = image, title = stringResource(R.string.product_slide_layout), onDismiss = { fullScreen = null })
    }
}
