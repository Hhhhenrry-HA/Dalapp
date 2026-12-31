package com.henry.dalapp.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Hints for Android's picker and preview affordance. Only the byte parser
// determines whether a file can actually be read.
private val documentTypes = mapOf(
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "pdf" to "application/pdf",
)

internal fun documentMime(name: String, kind: String = "") =
    documentTypes[kind] ?: documentTypes[name.substringAfterLast('.', "").lowercase()]

internal fun hasDocumentPreview(name: String, mime: String = "") =
    documentMime(name) != null || mime.substringBefore(';').trim().lowercase() in documentTypes.values

@Composable
internal fun DocumentTextButton(name: String, load: suspend () -> ByteArray) {
    var open by remember(name) { mutableStateOf(false) }
    TextButton({ open = true }) { Text(stringResource(R.string.document_read_text)) }
    if (open) DocumentTextDialog(name, load) { open = false }
}

// Keep large documents out of saved instance state and Markdown renderers.
// Bound each text layout, including documents with a single very long line.
private fun blocks(text: String) = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 2048, text.length)
        if (end < text.length) {
            if (text[end - 1].isHighSurrogate()) end--
            val line = (end - 1 downTo start + 1024).firstOrNull { text[it] == '\n' }
            if (line != null) end = line + 1
        }
        add(text.substring(start, end))
        start = end
    }
}

@Composable
internal fun DocumentTextDialog(name: String, load: suspend () -> ByteArray, dismiss: () -> Unit) {
    Dialog(onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        var pages by remember { mutableStateOf<JsonObject?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            try {
                val raw = load()
                pages = withContext(Dispatchers.Default) {
                    Json.parseToJsonElement(NativeBinding.documentPreview(raw)
                        .decodeToString(throwOnInvalidSequence = true)).jsonObject
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            }
        }
        SubPageScaffold(name.substringAfterLast('/'), dismiss) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).dalappPageWidth().padding(DalappSpacing.Page)) {
                val content = pages
                when {
                    failed -> Text(stringResource(R.string.document_read_error), color = MaterialTheme.colorScheme.error)
                    content == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    else -> DocumentPages(content)
                }
            }
        }
    }
}

@Composable
private fun DocumentPages(content: JsonObject) {
    val pages = content.getValue("pages").jsonArray
    var index by remember { mutableIntStateOf(0) }
    var textOnly by remember { mutableStateOf(false) }
    if (pages.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({ index-- }, enabled = !textOnly && index > 0) { Text(stringResource(R.string.office_prev)) }
            TextButton({ textOnly = !textOnly }) {
                Text(stringResource(if (textOnly) R.string.office_preview else R.string.office_full_text))
            }
            TextButton({ index++ }, enabled = !textOnly && index < pages.lastIndex) { Text(stringResource(R.string.office_next)) }
        }
    }
    val page = if (textOnly) null else pages.getOrNull(index)?.jsonObject
    val grid = page?.get("rows") as? JsonArray
    key(index, textOnly) {
        val scroll = rememberScrollState()
        if (page != null) Text(stringResource(R.string.office_position, index + 1, pages.size,
            page["name"]?.jsonPrimitive?.content.orEmpty()), style = MaterialTheme.typography.titleSmall)
        val body = if (grid != null) "" else (page ?: content).getValue("text").jsonPrimitive.content
        val lines = remember(body) { blocks(body) }
        val cellWidth = 156.dp
        val sheetWidth = remember(grid) {
            cellWidth * (grid?.maxOfOrNull { row ->
                row.jsonArray.sumOf { 1 + it.jsonArray[2].jsonPrimitive.int }
            } ?: 0)
        }
        LazyColumn(Modifier.fillMaxSize()) {
            if (page != null && grid == null && "boxes" in page) item { Slide(page, index) }
            if (grid != null) {
                item { Text(stringResource(R.string.office_grid_hint), Modifier.widthIn(max = 320.dp)) }
                items(grid.size) { row ->
                    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).width(sheetWidth)) {
                        for (entry in grid[row].jsonArray) {
                            val cell = entry.jsonArray
                            val skipped = cell[2].jsonPrimitive.int
                            if (skipped > 0) Spacer(Modifier.width(cellWidth * skipped))
                            Column(Modifier.width(cellWidth).border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(6.dp)) {
                                Text(cell[0].jsonPrimitive.content, style = MaterialTheme.typography.labelSmall)
                                SelectionContainer { Text(cell[1].jsonPrimitive.content.take(2048), maxLines = 6,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
                            }
                        }
                    }
                }
            }
            items(lines) { paragraph -> SelectionContainer { Text(paragraph) } }
        }
    }
}

@Composable
private fun Slide(page: JsonObject, index: Int) {
    fun JsonObject.f(key: String) = getValue(key).jsonPrimitive.float.coerceIn(-2f, 4f)
    Text(stringResource(R.string.product_slide_caption, index + 1,
        page.getValue("outside").jsonPrimitive.int, page.getValue("omitted").jsonPrimitive.int),
        style = MaterialTheme.typography.labelSmall)
    BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(page.f("ratio")).clipToBounds()
        .border(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        val width = maxWidth
        val height = maxHeight
        for (item in page.getValue("boxes").jsonArray) {
            val shape = item.jsonObject
            val title = when (shape.getValue("kind").jsonPrimitive.content) {
                "pic" -> R.string.product_slide_image
                "chart" -> R.string.product_slide_chart
                "table" -> R.string.product_slide_table
                "grpSp" -> R.string.product_slide_group
                else -> R.string.product_slide_object
            }
            Surface(Modifier.offset(width * shape.f("x"), height * shape.f("y"))
                .requiredSize(width * shape.f("w"), height * shape.f("h"))
                .border(1.dp, MaterialTheme.colorScheme.primary).clipToBounds(),
                color = MaterialTheme.colorScheme.primaryContainer) {
                val name = shape.getValue("name").jsonPrimitive.content
                Text(if (name.isBlank()) stringResource(title) else name,
                    Modifier.padding(2.dp), fontSize = 10.sp, lineHeight = 12.sp)
            }
        }
    }
    Text(stringResource(R.string.product_slide_layout), style = MaterialTheme.typography.bodySmall)
    if ("charts" in page) {
        val values = page["charts"]?.jsonPrimitive?.contentOrNull
        if (values.isNullOrBlank()) {
            Text(stringResource(R.string.office_chart_unavailable), style = MaterialTheme.typography.bodySmall)
        } else {
            Text(stringResource(R.string.product_slide_chart_values), style = MaterialTheme.typography.labelMedium)
            SelectionContainer { Text(values, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
